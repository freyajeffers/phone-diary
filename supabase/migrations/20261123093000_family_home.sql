-- §23.17 "Is she home?"
--
-- The persona's first question, and the last thing the UX review left open, because it
-- needs a decision rather than a fix: what counts as home?
--
-- The decision taken here is the least presumptuous one available — **the parent
-- declares home; the server never infers it.** No clustering of past positions, no
-- "most nights she is here", no address lookup. Inferring a home from movement would
-- mean the diary quietly holds a fact the parent never stated, which is exactly the
-- kind of conclusion a transparency product must not draw on its own.
--
-- The point can be taken from a location the phone actually reported (the portal offers
-- "use her last seen place"), which keeps the parent from typing coordinates, and the
-- radius is theirs to adjust. Everything is one row per family, replaceable, clearable.

create table if not exists public.family_home (
  family_id uuid primary key references public.families (id) on delete cascade,
  latitude double precision not null check (latitude between -90 and 90),
  longitude double precision not null check (longitude between -180 and 180),
  radius_m integer not null default 150 check (radius_m between 25 and 10000),
  -- When the point came from an actual fix, record when that fix was taken: a home
  -- declared from a three-day-old position should say so rather than look current.
  from_location_at timestamptz,
  set_by uuid not null references public.users (id),
  set_at timestamptz not null default now()
);

alter table public.family_home enable row level security;

-- No policies and no grants: like every other table in this schema, clients reach it
-- only through the RPCs below, so a home point cannot be read or written by a device
-- that happens to hold a valid token.

-- ---------------------------------------------------------------------------
-- set / clear
-- ---------------------------------------------------------------------------
create or replace function public.rpc_set_home_v1(
  p_family uuid,
  p_latitude double precision,
  p_longitude double precision,
  p_radius_m integer default 150,
  p_from_location_at timestamptz default null
)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_radius integer := coalesce(p_radius_m, 150);
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  if p_latitude is null or p_longitude is null then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'latitude and longitude are required';
  end if;
  if p_latitude not between -90 and 90 or p_longitude not between -180 and 180 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'coordinates out of range';
  end if;
  if v_radius not between 25 and 10000 then
    raise exception using errcode = 'PT400', message = 'VALIDATION_FAILED',
      detail = 'radius must be between 25 and 10000 metres';
  end if;

  insert into public.family_home as h (
    family_id, latitude, longitude, radius_m, from_location_at, set_by, set_at)
  values (p_family, p_latitude, p_longitude, v_radius, p_from_location_at, v_user, now())
  on conflict (family_id) do update
    set latitude = excluded.latitude,
        longitude = excluded.longitude,
        radius_m = excluded.radius_m,
        from_location_at = excluded.from_location_at,
        set_by = excluded.set_by,
        set_at = excluded.set_at;

  perform public.append_audit(
    p_family, 'user', v_user, 'SET_HOME', 'family', p_family,
    jsonb_build_object('radius_m', v_radius));

  return jsonb_build_object(
    'latitude', p_latitude,
    'longitude', p_longitude,
    'radius_m', v_radius,
    'from_location_at', p_from_location_at,
    'set_at', now());
end;
$function$;

create or replace function public.rpc_clear_home_v1(p_family uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'pg_temp'
as $function$
declare
  v_user uuid;
  v_removed integer;
begin
  v_user := public.ensure_user();
  perform public.require_family_role(p_family, array['owner', 'parent']);

  delete from public.family_home where family_id = p_family;
  get diagnostics v_removed = row_count;

  if v_removed > 0 then
    perform public.append_audit(
      p_family, 'user', v_user, 'CLEAR_HOME', 'family', p_family, '{}'::jsonb);
  end if;

  return jsonb_build_object('cleared', v_removed > 0);
end;
$function$;

-- ---------------------------------------------------------------------------
-- status: where each phone was, relative to a home the parent declared
-- ---------------------------------------------------------------------------
-- Distance is the haversine great-circle distance. At these scales (a school, a
-- neighbourhood) the error against a geodesic is centimetres; the point of the number
-- is "at home or not", and anything finer would overstate what a phone fix supports.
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
      (e.payload ->> 'accuracy_m')::double precision as accuracy_m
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
           'accuracy_m', l.accuracy_m,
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

grant execute on function public.rpc_set_home_v1(uuid, double precision, double precision, integer, timestamptz) to authenticated;
grant execute on function public.rpc_clear_home_v1(uuid) to authenticated;
grant execute on function public.rpc_home_status_v1(uuid) to authenticated;

comment on table public.family_home is
  'A home point a parent declared, one per family. Never inferred from movement: the '
  'diary may not hold a conclusion the parent never stated.';
